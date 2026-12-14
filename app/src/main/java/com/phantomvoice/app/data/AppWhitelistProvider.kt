package com.phantomvoice.app.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class InstalledAppEntry(
    val packageName: String,
    val label: String,
    val uid: Int,
    val isProtected: Boolean,
    val protectReason: String? = null,
    val hasAudioPermission: Boolean = false,
)

/**
 * 进程级应用图标 LRU 内存缓存：
 * 后台线程按 128px 解码一次后常驻复用，列表 120fps 滑动零主线程卡顿。
 */
object AppIconCache {
    private val cache = LruCache<String, ImageBitmap>(120)

    fun get(packageName: String): ImageBitmap? = cache.get(packageName)

    suspend fun load(context: Context, packageName: String, sizePx: Int = 108): ImageBitmap? {
        cache.get(packageName)?.let { return it }
        return withContext(Dispatchers.IO) {
            cache.get(packageName)?.let { return@withContext it }
            runCatching {
                val drawable = context.applicationContext.packageManager.getApplicationIcon(packageName)
                val target = sizePx.coerceIn(72, 144)
                drawable.toBitmap(width = target, height = target, config = Bitmap.Config.ARGB_8888)
                    .asImageBitmap()
            }.getOrNull()?.also { bmp ->
                cache.put(packageName, bmp)
            }
        }
    }
}

object AppWhitelistProvider {
    suspend fun loadSelectableApps(context: Context): List<InstalledAppEntry> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchablePkgs = runCatching {
            pm.queryIntentActivities(launcherIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .toHashSet()
        }.getOrDefault(emptySet())

        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        val result = ArrayList<InstalledAppEntry>(64)
        for (app in apps) {
            val uid = app.uid
            if (uid < 10000) continue
            val isDafeiyu = app.packageName == ProtectedPackages.DAFEIIYU
            val isSelf = app.packageName == ProtectedPackages.SELF
            if (isSelf) continue

            if (isDafeiyu) {
                val label = runCatching { pm.getApplicationLabel(app).toString() }.getOrDefault(app.packageName)
                result.add(
                    InstalledAppEntry(
                        packageName = app.packageName,
                        label = label,
                        uid = uid,
                        isProtected = true,
                        protectReason = "已强制保护：隔离受保护通信应用",
                    ),
                )
                continue
            }

            if (app.packageName in ProtectedPackages.forbidden) continue

            // 过滤掉所有系统内置/商店更新的系统底层组件（如 WebView、无障碍套件、OCR 插件等）以及无桌面入口的后台组件
            val isSystemApp = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSystemApp) continue
            if (launchablePkgs.isNotEmpty() && app.packageName !in launchablePkgs) continue

            val label = runCatching { pm.getApplicationLabel(app).toString() }
                .getOrDefault(app.packageName)
            val hasAudio = runCatching {
                val pkgInfo = pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
                pkgInfo.requestedPermissions?.contains(Manifest.permission.RECORD_AUDIO) == true
            }.getOrDefault(false)

            result.add(
                InstalledAppEntry(
                    packageName = app.packageName,
                    label = label,
                    uid = uid,
                    isProtected = false,
                    hasAudioPermission = hasAudio,
                ),
            )
        }
        result.sortedWith(
            compareBy<InstalledAppEntry> { it.isProtected }
                .thenByDescending { it.hasAudioPermission }
                .thenBy { it.label.lowercase() },
        )
    }

    fun resolveTargetUids(context: Context, packages: Set<String>): List<Int> {
        val pm = context.packageManager
        val uids = LinkedHashSet<Int>()
        for (pkg in packages) {
            if (pkg in ProtectedPackages.forbidden) continue
            val uid = runCatching { pm.getApplicationInfo(pkg, 0).uid }.getOrNull() ?: continue
            if (ProtectedPackages.isAllowedTarget(pkg, uid)) {
                uids.add(uid)
            }
        }
        return uids.toList()
    }

    /** 过滤掉已卸载或受保护的幽灵包名，返回当前真实可用的白名单集合。 */
    fun filterInstalledTargetPackages(context: Context, packages: Set<String>): Set<String> {
        if (packages.isEmpty()) return emptySet()
        val pm = context.packageManager
        val valid = LinkedHashSet<String>()
        for (pkg in packages) {
            if (pkg in ProtectedPackages.forbidden) continue
            val uid = runCatching { pm.getApplicationInfo(pkg, 0).uid }.getOrNull() ?: continue
            if (ProtectedPackages.isAllowedTarget(pkg, uid)) {
                valid.add(pkg)
            }
        }
        return valid
    }
}
