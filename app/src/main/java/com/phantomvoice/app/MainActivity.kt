package com.phantomvoice.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import com.phantomvoice.app.service.PhantomRuntimeHub
import com.phantomvoice.app.ui.PhantomMainScreen
import com.phantomvoice.app.ui.PhantomTheme
import com.phantomvoice.app.ui.PhantomViewModel

class MainActivity : ComponentActivity() {
    private val viewModel: PhantomViewModel by viewModels()
    private var pendingStartAfterPermission = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (pendingStartAfterPermission && micGranted) {
            pendingStartAfterPermission = false
            viewModel.startEngine()
        } else {
            val wasPending = pendingStartAfterPermission
            pendingStartAfterPermission = false
            if (wasPending && !micGranted) {
                viewModel.showMicPermissionDeniedBlocker()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // U03：麦克风系统授权弹窗期间若 Activity 因配置变化/内存回收重建，恢复待启动意图，避免授权后无反应
        pendingStartAfterPermission = savedInstanceState?.getBoolean(KEY_PENDING_START_AFTER_PERM, false) ?: false
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        setContent {
            PhantomTheme {
                PhantomMainScreen(
                    viewModel = viewModel,
                    onStartEngineWithPermissions = { startEngineAfterPermissionCheck() },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PENDING_START_AFTER_PERM, pendingStartAfterPermission)
    }

    override fun onStart() {
        super.onStart()
        PhantomRuntimeHub.setAppInForeground(true)
    }

    override fun onStop() {
        PhantomRuntimeHub.setAppInForeground(false)
        super.onStop()
    }

    /**
     * 先执行友好预检（白名单 / 密钥 / Shizuku 或 Root 授权），全部就绪后再校验麦克风权限：
     * - 任何权限缺失都拒绝启动并给出暖纸友好提示，不拉起服务、不闪通知栏、不进红态错误；
     * - 麦克风权限未授时弹系统框，允许后自动接续启动，拒绝时给出友好引导。
     */
    private fun startEngineAfterPermissionCheck() {
        viewModel.runStartPreflight {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val missing = listOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.READ_PHONE_STATE,
            ).filter { perm ->
                ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
            }

            if (!hasMic) {
                pendingStartAfterPermission = true
                permissionLauncher.launch(missing.toTypedArray())
                return@runStartPreflight
            }
            if (missing.isNotEmpty()) {
                permissionLauncher.launch(missing.toTypedArray())
            }
            viewModel.startEngine()
        }
    }

    private companion object {
        const val KEY_PENDING_START_AFTER_PERM = "pending_start_after_permission"
    }
}
