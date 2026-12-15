package com.phantomvoice.app.mcp

import com.phantomvoice.app.data.PhantomSettings
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class McpRuntimeSnapshot(
    val running: Boolean = false,
    val port: Int = PhantomSettings.DEFAULT_MCP_PORT,
    val lastError: String = "",
    val totalRequests: Int = 0,
    val lastToolName: String = "",
    val overlayKeepAliveAttached: Boolean = false,
) {
    val endpointUrl: String
        get() = "http://127.0.0.1:$port/mcp"
}

object McpRuntimeHub {
    private val _snapshot = MutableStateFlow(McpRuntimeSnapshot())
    val snapshot: StateFlow<McpRuntimeSnapshot> = _snapshot.asStateFlow()

    fun update(transform: (McpRuntimeSnapshot) -> McpRuntimeSnapshot) {
        _snapshot.update(transform)
    }

    fun recordToolCall(toolName: String) {
        _snapshot.update { cur ->
            cur.copy(
                totalRequests = cur.totalRequests + 1,
                lastToolName = toolName,
            )
        }
    }

    /** 生成 32 位高熵 URL-safe 十六进制随机 Bearer Token。 */
    fun generateBearerToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return "pv_${sb}"
    }
}
