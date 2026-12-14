package com.phantomvoice.app.engine

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.MediaRecorder
import android.os.Process
import com.phantomvoice.app.bridge.BtScoMicGainNormalizer
import com.phantomvoice.app.bridge.PcmMath
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class MicCaptureTelemetry(
    val micDevice: String = "-",
    val silenced: Boolean = false,
    val micRms: Int = 0,
)

/**
 * 宿主侧真实麦克风采集器（运行于 com.phantomvoice.app 自身前台麦克风服务内，uid >= 10000）：
 * - 配合 uid=1000 子进程下发的 OPLUS_SET_ALLOWED_APP_RECORD=<hostUid>|3，在第三方应用前台录音时保持并发不被静音；
 * - 保持原始纯净 16kHz PCM 采集（不挂载系统 NoiseSuppressor/AEC 以避免高通 DSP 开头收敛吞掉前几个字；
 *   降噪由豆包 BigModel ASR 服务端完成，防回声由外放抗自激门控与耳机拔插自动保护负责）。
 */
class HostMicCapture(
    private val onCaptureError: (String) -> Unit = {},
) : Closeable {
    private val running = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val _frames = Channel<ByteArray>(capacity = 64)
    private val _telemetry = MutableStateFlow(MicCaptureTelemetry())
    @Volatile
    private var recorder: AudioRecord? = null
    @Volatile
    private var worker: Thread? = null

    val frames: ReceiveChannel<ByteArray> get() = _frames
    val telemetry: StateFlow<MicCaptureTelemetry> get() = _telemetry.asStateFlow()

    @SuppressLint("MissingPermission")
    fun start() {
        synchronized(lifecycleLock) {
            if (!running.compareAndSet(false, true)) return
            var createdRec: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                require(minBuf > 0) { "无法获取麦克风缓冲区大小（$minBuf）" }
                val rec = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE_HZ)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(minBuf, CHUNK_BYTES * 8))
                    .build()
                createdRec = rec
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("本机麦克风初始化失败，请确认已授予录音权限")
                }
                rec.startRecording()
                recorder = rec

                val routedDevRef = AtomicReference<AudioDeviceInfo?>(runCatching { rec.routedDevice }.getOrNull())
                val routingListener = AudioRouting.OnRoutingChangedListener { router ->
                    routedDevRef.set(runCatching { router.routedDevice }.getOrNull())
                }
                runCatching { rec.addOnRoutingChangedListener(routingListener, null) }

                worker = Thread({
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                    val buf = ByteArray(CHUNK_BYTES)
                    val btGainNormalizer = BtScoMicGainNormalizer()
                    var ticks = 0
                    var consecutiveErrors = 0
                    var fatalErrorReason: String? = null
                    try {
                        while (running.get()) {
                            val read = rec.read(buf, 0, buf.size)
                            if (read <= 0) {
                                if (!running.get()) break
                                consecutiveErrors++
                                if (consecutiveErrors >= MAX_CONSECUTIVE_READ_ERRORS) {
                                    fatalErrorReason = "本机麦克风连续读取失败（code=$read），请检查录音权限或占用应用"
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
                                routedDevRef.set(runCatching { rec.routedDevice }.getOrNull())
                            }
                            val routedDev = routedDevRef.get()
                            btGainNormalizer.processInPlace(
                                bytes = buf,
                                length = read,
                                active = BtScoMicGainNormalizer.isBluetoothVoiceMicDeviceType(routedDev?.type),
                            )
                            val payload = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                            if (!_frames.trySend(payload).isSuccess) {
                                _frames.tryReceive()
                                _frames.trySend(payload)
                            }
                            if (ticks % 10 == 0) {
                                val rms = PcmMath.computeRmsPcm16Le(buf, read)
                                val devName = formatDevice(routedDev)
                                val silenced = runCatching {
                                    rec.activeRecordingConfiguration?.isClientSilenced == true
                                }.getOrDefault(false)
                                _telemetry.value = MicCaptureTelemetry(
                                    micDevice = devName,
                                    silenced = silenced,
                                    micRms = rms,
                                )
                            }
                            ticks++
                        }
                    } finally {
                        _frames.close()
                        runCatching { rec.removeOnRoutingChangedListener(routingListener) }
                        runCatching { rec.stop() }
                        runCatching { rec.release() }
                        val err = fatalErrorReason
                        if (err != null && running.get()) {
                            runCatching { onCaptureError(err) }
                        }
                    }
                }, "pv-host-mic").apply { start() }
            } catch (t: Throwable) {
                running.set(false)
                recorder = null
                runCatching { createdRec?.stop() }
                runCatching { createdRec?.release() }
                throw t
            }
        }
    }

    override fun close() {
        val workerToJoin: Thread?
        synchronized(lifecycleLock) {
            if (!running.compareAndSet(true, false)) return
            runCatching { recorder?.stop() }
            workerToJoin = worker
            worker = null
            recorder = null
        }
        workerToJoin?.interrupt()
        runCatching { workerToJoin?.join(1000) }
        _frames.close()
    }

    private fun formatDevice(dev: AudioDeviceInfo?): String {
        if (dev == null) return "-"
        return when (dev.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "手机麦克风"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙耳机麦"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "LE Audio 蓝牙耳机"
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "r_submix（异常）"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
            else -> "TYPE_${dev.type}"
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val CHUNK_BYTES = 640 // 20ms @ 16kHz MONO PCM16
        const val MAX_CONSECUTIVE_READ_ERRORS = 25
    }
}
