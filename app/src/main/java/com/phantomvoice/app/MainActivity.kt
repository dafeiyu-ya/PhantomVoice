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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.phantomvoice.app.service.PhantomRuntimeHub
import com.phantomvoice.app.ui.PhantomMainScreen
import com.phantomvoice.app.ui.PhantomTheme
import com.phantomvoice.app.ui.PhantomViewModel
import kotlinx.coroutines.launch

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
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.startPreflightPassedEvents.collect {
                    launchPermissionsAndStartEngine()
                }
            }
        }
        setContent {
            PhantomTheme {
                PhantomMainScreen(
                    viewModel = viewModel,
                    onStartEngineWithPermissions = { viewModel.runStartPreflight() },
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
     * 预检通过后在当前存活 Activity 上校验麦克风等运行时权限并启动引擎：
     * - 通过 ViewModel 一次性事件流 + repeatOnLifecycle(STARTED) 触发，即使旋屏/折叠屏切换重建也能无缝接续且绝不调用已注销的 permissionLauncher。
     */
    private fun launchPermissionsAndStartEngine() {
        if (isFinishing || isDestroyed) return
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
            return
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
        viewModel.startEngine()
    }

    private companion object {
        const val KEY_PENDING_START_AFTER_PERM = "pending_start_after_permission"
    }
}
