package com.phantomvoice.app

import android.app.Application
import android.content.Context
import com.phantomvoice.app.data.SettingsStore

class PhantomVoiceApp : Application() {
    /** 进程级共享 SettingsStore 实例，确保配置读取、写入及损坏态（decodeCorrupted）在 UI、前台服务与 MCP 间单一真相同步。 */
    val settingsStore: SettingsStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        SettingsStore(applicationContext)
    }

    companion object {
        fun settingsStore(context: Context): SettingsStore {
            val app = context.applicationContext as? PhantomVoiceApp
            return app?.settingsStore ?: SettingsStore(context.applicationContext)
        }
    }
}
