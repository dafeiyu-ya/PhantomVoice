package com.phantomvoice.app.bridge

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

enum class ShizukuAvailability {
    NOT_INSTALLED,
    NOT_RUNNING,
    NEEDS_PERMISSION,
    READY,
}

data class ShizukuStatus(
    val availability: ShizukuAvailability,
    val uid: Int = -1,
    val summary: String,
) {
    val isReady: Boolean get() = availability == ShizukuAvailability.READY
}

/**
 * 免 Root Shizuku 音频桥启动助手（原创封装，零第三方兼容层负担）：
 * - 实时探测 Shizuku 安装/服务运行/授权状态与运行身份（通常为 shell uid=2000）；
 * - 申请 Shizuku 运行时授权；
 * - 通过 Shizuku 远程进程接口以 uid=2000 拉起 `app_process64`，经匿名 stdio 管道与宿主安全通信。
 */
object ShizukuBridgeHelper {
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private val permissionReqSeq = AtomicInteger(7100)
    private val pendingPermissionListener = AtomicReference<Shizuku.OnRequestPermissionResultListener?>(null)

    fun isShizukuInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    fun openShizukuApp(context: Context): Boolean = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return false
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    internal fun resolveAppProcessPath(): String =
        if (File("/system/bin/app_process64").exists()) {
            "/system/bin/app_process64"
        } else {
            "/system/bin/app_process"
        }

    fun queryStatus(context: Context): ShizukuStatus {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            return if (isShizukuInstalled(context)) {
                ShizukuStatus(
                    availability = ShizukuAvailability.NOT_RUNNING,
                    summary = "Shizuku 未启动（请先在 Shizuku 中开启无线调试启动）",
                )
            } else {
                ShizukuStatus(
                    availability = ShizukuAvailability.NOT_INSTALLED,
                    summary = "尚未安装 Shizuku（免 Root 模式需先安装并启动 Shizuku）",
                )
            }
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(false)) {
            return ShizukuStatus(
                availability = ShizukuAvailability.NOT_RUNNING,
                summary = "Shizuku 版本过旧，请升级至 v11 及以上",
            )
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        if (!granted) {
            return ShizukuStatus(
                availability = ShizukuAvailability.NEEDS_PERMISSION,
                uid = uid,
                summary = "Shizuku 已运行 · 点击右侧授权幻声AI",
            )
        }
        val uidLabel = when (uid) {
            2000 -> "shell uid=2000"
            0 -> "root uid=0（将降权至 shell 2000）"
            else -> "uid=$uid"
        }
        return ShizukuStatus(
            availability = ShizukuAvailability.READY,
            uid = uid,
            summary = "Shizuku 已就绪 · $uidLabel",
        )
    }

    fun requestPermission(onResult: (Boolean) -> Unit) {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            onResult(false)
            return
        }
        val alreadyGranted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (alreadyGranted) {
            onResult(true)
            return
        }
        val reqCode = permissionReqSeq.incrementAndGet()
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != reqCode) return
                pendingPermissionListener.compareAndSet(this, null)
                runCatching { Shizuku.removeRequestPermissionResultListener(this) }
                onResult(grantResult == PackageManager.PERMISSION_GRANTED)
            }
        }
        pendingPermissionListener.getAndSet(listener)?.let { prev ->
            runCatching { Shizuku.removeRequestPermissionResultListener(prev) }
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(reqCode)
        }.onFailure {
            pendingPermissionListener.compareAndSet(listener, null)
            runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
            onResult(false)
        }
    }

    internal fun quotePosixShellArg(raw: String): String =
        "'" + raw.replace("'", "'\"'\"'") + "'"

    /**
     * 经 Shizuku 拉起 `app_process64` 执行受控音频桥：
     * - 常规免 Root 无线调试（uid=2000）：直接以 `com.android.shell` 身份拉起；
     * - 若用户以 Root 启动了 Shizuku（uid=0）：自动降权到 `su 2000` 以避免 uid=0 录音静音目标应用。
     */
    @Throws(IOException::class)
    fun launchBridgeProcess(apkPath: String, mainClass: String): Process {
        require(!apkPath.contains('\u0000') && !apkPath.contains('\n') && !apkPath.contains('\r')) {
            "非法的 APK 路径"
        }
        require(mainClass.matches(Regex("^[A-Za-z0-9_.]+$"))) {
            "非法的入口类名"
        }
        val shizukuUid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val appProcess = resolveAppProcessPath()
        val cmd: Array<String> = if (shizukuUid == 0) {
            val inner = "env CLASSPATH=${quotePosixShellArg(apkPath)} ${quotePosixShellArg(appProcess)} /system/bin ${quotePosixShellArg(mainClass)}"
            arrayOf(
                "sh",
                "-c",
                "if command -v su >/dev/null 2>&1; then exec su 2000 -c ${quotePosixShellArg(inner)}; else exec $inner; fi",
            )
        } else {
            arrayOf(
                "env",
                "CLASSPATH=$apkPath",
                appProcess,
                "/system/bin",
                mainClass,
            )
        }
        return try {
            val newProcMethod = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            )
            newProcMethod.isAccessible = true
            newProcMethod.invoke(null, cmd, null, null) as? Process
                ?: throw IOException("Shizuku 未返回子进程句柄")
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            throw IOException("通过 Shizuku 启动音频桥失败：${cause.message ?: cause.javaClass.simpleName}", cause)
        }
    }
}
